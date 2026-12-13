package com.hewei.hukori.hook

import com.hewei.hukori.model.DeviceTriggers as D
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class DeviceObservationsTest {
    @get:Rule val directory = TemporaryFolder()
    @Test fun initialBatteryIsSilentAndOnlyChangedMeasurementsPublish() {
        val first = DeviceObservations.Battery(20, 350, 0)
        assertTrue(DeviceObservations.battery(null, first).isEmpty())
        assertTrue(DeviceObservations.battery(first, first).isEmpty())
        val events = DeviceObservations.battery(first, first.copy(level = 19, temperatureTenths = 351))
        assertEquals(listOf(D.BATTERY_LEVEL, D.BATTERY_TEMPERATURE), events.map { it.provider })
        assertEquals(JsonPrimitive(35.1), events.last().values["temperature"])
    }
    @Test fun unavailableBatteryReestablishesBaselineWithoutInventingZero() {
        val valid = DeviceObservations.Battery(0, -10, 0)
        val missing = DeviceObservations.Battery(null, null, 0)
        assertTrue(DeviceObservations.battery(valid, missing).isEmpty())
        assertTrue(DeviceObservations.battery(missing, valid).isEmpty())
        assertEquals(2, DeviceObservations.battery(valid, valid.copy(level = 1, temperatureTenths = 0)).size)
    }
    @Test fun powerTracksExternalConnectionAcrossFullAndChargingSourceChanges() {
        val disconnected = DeviceObservations.Battery(100, 350, 0)
        val usb = disconnected.copy(plugType = 2)
        val wireless = usb.copy(plugType = 4)
        val dock = usb.copy(plugType = 8)
        assertEquals(JsonPrimitive(true), DeviceObservations.battery(disconnected, usb).single().values["enabled"])
        assertTrue(DeviceObservations.battery(usb, wireless).isEmpty())
        assertTrue(DeviceObservations.battery(wireless, dock).isEmpty())
        assertEquals(JsonPrimitive(false), DeviceObservations.battery(dock, disconnected).single().values["enabled"])
    }
    private fun clip(text: String? = "text", uri: String? = null, html: String? = null) = DeviceObservations.Clip(listOf("text/plain"), listOf(DeviceObservations.ClipItem(text, html, uri)))
    @Test fun clipboardWritesAndClearHaveIndependentContentChangeFlags() {
        assertNull(DeviceObservations.clipboard(null, null, null))
        assertEquals(JsonPrimitive(true), DeviceObservations.clipboard(null, clip(), "a")!!.values["contentChanged"])
        assertEquals(JsonPrimitive(false), DeviceObservations.clipboard(clip(), clip(), "different.app")!!.values["contentChanged"])
        val cleared = DeviceObservations.clipboard(clip(), null, null)!!
        assertEquals(JsonPrimitive(true), cleared.values["contentChanged"]); assertEquals(JsonPrimitive(true), cleared.values["cleared"])
        assertEquals(JsonNull, cleared.values["text"])
    }
    @Test fun clipboardDeduplicationUsesEntireContentNotDisplayPrefix() {
        val prefix = "a".repeat(5000)
        val changed = DeviceObservations.clipboard(clip(prefix + "1"), clip(prefix + "2"), "app")!!
        assertTrue(changed.truncated); assertEquals(JsonPrimitive(true), changed.values["contentChanged"])
        assertEquals(2048, changed.values.getValue("text").jsonPrimitive.content.length)
        assertEquals(JsonPrimitive(false), DeviceObservations.clipboard(clip(prefix), clip(prefix), "app")!!.values["contentChanged"])
    }
    @Test fun clipboardRichContentReferencesAndMimeTypesParticipateInComparison() {
        assertEquals(JsonPrimitive(true), DeviceObservations.clipboard(clip(html = "<b>text</b>"), clip(html = "<i>text</i>"), null)!!.values["contentChanged"])
        assertEquals(JsonPrimitive(true), DeviceObservations.clipboard(clip(null, "content://owned/1"), clip(null, "content://owned/2"), null)!!.values["contentChanged"])
        assertEquals(JsonPrimitive(true), DeviceObservations.clipboard(clip(), clip().copy(mimeTypes = listOf("text/html")), null)!!.values["contentChanged"])
    }
    @Test fun usbDisconnectRetainsCapturedIdentityAndVisibilityKeepsDisplay() {
        val identity = mapOf("kind" to JsonPrimitive("HOST"), "deviceName" to JsonPrimitive("/dev/bus/usb/001/002"))
        val unplug = DeviceObservations.transition(D.USB, true, false, identity)!!
        assertEquals(identity["deviceName"], unplug.values["deviceName"])
        assertNull(DeviceObservations.transition(D.USB, false, false, identity))
        assertEquals(JsonPrimitive(2), DeviceObservations.transition(D.IME, false, true, mapOf("displayId" to JsonPrimitive(2)))!!.values["displayId"])
    }
    @Test fun failedUsbEnumerationAndDuplicateCallbacksCannotCreateConnections() {
        val device = mapOf("deviceName" to JsonPrimitive("owned-usb"), "kind" to JsonPrimitive("HOST"))
        assertNull(DeviceObservations.usbHost(null, null, true))
        assertNull(DeviceObservations.usbHost(device, device, true))
        assertNull(DeviceObservations.usbHost(null, null, false))
        assertNull(DeviceObservations.usbHost(device, device, false))
        assertEquals(JsonPrimitive(true), DeviceObservations.usbHost(null, device, true)!!.values["enabled"])
        val unplug = DeviceObservations.usbHost(device, null, false)!!
        assertEquals(JsonPrimitive("owned-usb"), unplug.values["deviceName"])
        assertEquals(JsonPrimitive(false), unplug.values["enabled"])
    }
    @Test fun clipboardProjectionAndPendingSnapshotsHaveSeparateMemoryBounds() {
        val many = DeviceObservations.Clip(listOf("text/plain"), List(32) { DeviceObservations.ClipItem("x".repeat(4096), "<p>".repeat(1000), null) })
        val event = DeviceObservations.clipboard(many, many, "app")!!
        fun characters(value: JsonElement): Int = when (value) {
            is JsonObject -> value.values.sumOf { characters(it) }
            is JsonArray -> value.sumOf { characters(it) }
            is JsonPrimitive -> if (value.isString) value.content.length else 0
        }
        assertTrue(event.truncated)
        assertTrue(characters(JsonObject(event.values)) <= 8192)
        assertEquals(JsonPrimitive(false), event.values["contentChanged"])
        val budget = SnapshotBudget(100)
        assertTrue(budget.reserve(80)); assertFalse(budget.reserve(21)); assertTrue(budget.reserve(20))
        budget.release(80); assertTrue(budget.reserve(80)); assertFalse(budget.reserve(1))
        budget.release(100); assertTrue(budget.reserve(100)); budget.release(100)
    }
    @Test fun bootClaimPersistsAcrossModuleInstancesButAllowsNextKernelBoot() {
        val file = directory.root.resolve("boot/last-boot")
        val first = "12345678-1234-1234-1234-123456789abc"
        val second = "12345678-1234-1234-1234-123456789abd"
        assertTrue(BootOccurrenceGate(file).claim(first))
        assertFalse(BootOccurrenceGate(file).claim(first))
        assertTrue(BootOccurrenceGate(file).claim(second))
        assertFalse(BootOccurrenceGate(file).claim(second))
        assertFalse(file.resolveSibling("last-boot.new").exists())
    }
    @Test fun malformedBootIdentityCannotConsumeFutureOccurrence() {
        val file = directory.root.resolve("boot/last-boot")
        assertThrows(IllegalArgumentException::class.java) { BootOccurrenceGate(file).claim("") }
        assertFalse(file.exists())
    }
}
