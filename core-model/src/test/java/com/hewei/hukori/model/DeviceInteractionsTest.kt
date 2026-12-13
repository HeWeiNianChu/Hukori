package com.hewei.hukori.model

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class DeviceInteractionsTest {
    private fun node(id: String, vararg values: Pair<String, String>) = ScriptNode(provider = id, configuration = values.associate { it.first to JsonPrimitive(it.second) })
    private fun plan(id: String, vararg values: Pair<String, String>) = SystemControls.parse(node(id, *values))
    @Test fun catalogAndVersionCoverAllTenWithoutNewTriggers() {
        assertEquals(7, DeviceInteractions.actions.size); assertEquals(3, DeviceInteractions.conditions.size)
        DeviceInteractions.definitions.forEach { definition ->
            assertEquals(definition, SystemControls.definition(definition.script!!.provider))
            SystemControls.parse(definition.script!!, template = true)
            assertEquals(definition.script!!.provider in DeviceInteractions.conditions, definition.kind == CapabilityKind.CONDITION)
        }
    }
    @Test fun validatesOnlyActiveKeyAndVibrationFields() {
        plan(DeviceInteractions.KEY, "keyCode" to "bad", "holdMs" to "bad", "gapMs" to "bad")
        assertThrows(IllegalArgumentException::class.java) { plan(DeviceInteractions.KEY, "key" to "CUSTOM", "keyCode" to "0") }
        assertThrows(IllegalArgumentException::class.java) { plan(DeviceInteractions.KEY, "press" to "LONG", "holdMs" to "-1") }
        plan(DeviceInteractions.VIBRATE, "pattern" to "bad")
        assertArrayEquals(longArrayOf(0, 100, 50, 200), DeviceInteractions.waveform("0,100,50,200"))
        for(pattern in listOf("0,0", "-1,100", "0,60000,1,1", "x,100"))
            assertThrows(RuntimeException::class.java) { plan(DeviceInteractions.VIBRATE, "mode" to "WAVEFORM", "pattern" to pattern) }
    }
    @Test fun speechSupportsSixStreamsAndRejectsNonFiniteAndMissingData() {
        for(stream in DeviceInteractions.streams) assertEquals(stream, plan(DeviceInteractions.SPEAK, "text" to "hello", "stream" to stream).text("stream"))
        for(value in listOf("NaN", "Infinity", "0", "5")) assertThrows(IllegalArgumentException::class.java) { plan(DeviceInteractions.SPEAK, "text" to "hello", "rate" to value) }
        assertThrows(IllegalArgumentException::class.java) { plan(DeviceInteractions.SPEAK) }
        assertThrows(IllegalArgumentException::class.java) { plan(DeviceInteractions.MEDIA, "target" to "APP") }
        plan(DeviceInteractions.MEDIA, "target" to "APP", "packageName" to "test.music")
    }
    @Test fun emptyClipboardDoesNotReuseTextOrCoerceUris() {
        val empty = ClipboardSnapshot()
        assertTrue(empty.empty); assertNull(empty.asMap()["text"])
        assertTrue(ClipboardSnapshot(listOf(ClipboardItem(text = ""))).empty)
        assertFalse(empty.matches(plan(DeviceInteractions.CLIP_TEXT)))
        val image = ClipboardSnapshot(listOf(ClipboardItem(uri = "content://image/1", mimeTypes = listOf("image/png"))))
        assertFalse(image.empty); assertNull(image.asMap()["text"])
        assertTrue(image.matches(plan(DeviceInteractions.CLIP_TYPE, "type" to "IMAGE")))
        assertTrue(image.matches(plan(DeviceInteractions.CLIP_TYPE, "type" to "URI")))
        assertFalse(image.matches(plan(DeviceInteractions.CLIP_TEXT, "text" to "image")))
        assertEquals(emptyList<String>(), empty.asMap()["imageUris"])
    }
    @Test fun textMatchingPreservesAllModesAndBatchSemantics() {
        val sample = ClipboardSnapshot(listOf(ClipboardItem(text = "hello 123")))
        assertTrue(sample.matches(plan(DeviceInteractions.CLIP_TEXT, "text" to "hello\n123", "textCombination" to "ALL")))
        assertFalse(sample.matches(plan(DeviceInteractions.CLIP_TEXT, "text" to "hello\n456", "textCombination" to "ALL")))
        assertTrue(sample.matches(plan(DeviceInteractions.CLIP_TEXT, "text" to "hello\n456", "textCombination" to "ANY")))
        assertFalse(sample.matches(plan(DeviceInteractions.CLIP_TEXT, "text" to "hello", "textMode" to "EXACT")))
        assertTrue(sample.matches(plan(DeviceInteractions.CLIP_TEXT, "text" to "[0-9]+", "textMode" to "REGEX_CONTAINS")))
        assertFalse(sample.matches(plan(DeviceInteractions.CLIP_TEXT, "text" to "[0-9]+", "textMode" to "REGEX_FULL")))
        assertThrows(RuntimeException::class.java) { plan(DeviceInteractions.CLIP_TEXT, "text" to "[", "textMode" to "REGEX_FULL") }
    }
    @Test fun intentAndImageInputsKeepExplicitSemantics() {
        listOf("https://example.com", "geo:0,0", "intent:#Intent;action=android.intent.action.VIEW;end", "android-app://test.app").forEach { plan(DeviceInteractions.OPEN, "uri" to it) }
        assertThrows(IllegalArgumentException::class.java) { plan(DeviceInteractions.OPEN, "uri" to "not a link") }
        assertThrows(IllegalArgumentException::class.java) { plan(DeviceInteractions.WRITE, "type" to "IMAGE", "image" to "https://example.com/image.png") }
        assertEquals("content://image/1", DeviceInteractions.imageReference(mapOf("uri" to "content://image/1")))
        assertEquals("/some/file.png", DeviceInteractions.imageReference(mapOf("path" to "/some/file.png")))
    }
    @Test fun automaticReferencesResolveOnlyActiveFieldsAndPreserveImageObjects() {
        val data = mapOf("text" to "code 123", "shot" to mapOf("uri" to "content://image/1"), "bad" to emptyList<String>())
        val source = object : InputReferences.Source {
            override fun names(kind: InputReferences.Kind) = if(kind == InputReferences.Kind.CONTEXT) data.keys else emptySet()
            override fun get(kind: InputReferences.Kind, name: String) = if(kind == InputReferences.Kind.CONTEXT && name in data) InputReferences.Value(data[name]) else null
        }
        assertEquals("code 123", SystemControls.resolve(node(DeviceInteractions.WRITE, "text" to "{text}"), source).text("text"))
        val image = SystemControls.resolve(node(DeviceInteractions.WRITE, "type" to "IMAGE", "image" to "{shot}", "text" to "{bad}"), source)
        assertEquals("content://image/1", image.content)
        SystemControls.resolve(node(DeviceInteractions.KEY, "holdMs" to "{bad}"), source)
        SystemControls.resolve(node(DeviceInteractions.VIBRATE, "pattern" to "{bad}"), source)
        SystemControls.resolve(node(DeviceInteractions.MEDIA, "packageName" to "{bad}"), source)
    }

    @Test fun selectedImageFitsLegacyDraftTransportAndComponentRoundTrip() {
        val image = "data:image/png;base64," + "A".repeat((DeviceInteractions.MAX_IMAGE_BYTES + 2) / 3 * 4)
        val rule = RuleDefinition(hook = null, actions = listOf(node(DeviceInteractions.WRITE, "type" to "IMAGE", "image" to image)))
        Wire.validate(RuleSnapshot(rules = listOf(rule)))
        val component = rule.copy(actions = listOf(ScriptNode(component = CapabilityRef("builtin.${DeviceInteractions.WRITE}", 1,
            mapOf("type" to JsonPrimitive("IMAGE"), "image" to JsonPrimitive(image))))))
        Wire.validateRule(component)
        val resolved = CapabilityRules.resolve(component) { requireNotNull(SystemControls.definition(DeviceInteractions.WRITE)) }
        assertEquals(image, SystemControls.parse(resolved.actions.single()).text("image"))
    }

}
