package com.hewei.hukori.model

import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class UiPayloadBudgetTest {
    private fun <T> exactBudget(serializer: SerializationStrategy<T>, value: T) {
        val legacy = Wire.json.encodeToString(serializer, value).toByteArray(Charsets.UTF_8)
        UiPayloadBudget.check(serializer, value, legacy.size)
        assertThrows(IllegalArgumentException::class.java) {
            UiPayloadBudget.check(serializer, value, legacy.size - 1)
        }
    }

    @Test fun allDialogKindsRetainTheExactLegacyByteLimit() {
        DialogKind.entries.forEach { kind ->
            val spec = DialogCapabilities.default(kind).copy(title = "应弦 / 快速 🚀", message = "换行\n引号\"和斜线\\")
            exactBudget(DialogRequest.serializer(), DialogRequest("budget", 0, 1, spec, AppearancePreferences()))
        }
        exactBudget(DialogReply.serializer(), DialogReply("confirmed", fields = mapOf("中文" to JsonPrimitive("值 🚀"))))
    }

    @Test fun escapedStringsUnicodeAndLargeWriterChunksMatchLegacyEncoding() {
        val value = buildJsonObject {
            put("prefix", "a".repeat(16381))
            put("quoted", "\"\\[]{}\n应弦🚀".repeat(4096))
            put("items", JsonArray(List(1000) { JsonPrimitive("项目 $it") }))
        }
        exactBudget(JsonElement.serializer(), value)
        UiPayloadBudget.check(JsonElement.serializer(), value, 1024 * 1024, 2)
    }

    @Test fun stringsDoNotCountAsNestingAndDepthLimitIsInclusive() {
        var value: JsonElement = JsonPrimitive("[\\\"{]}".repeat(4096))
        repeat(96) { value = JsonArray(listOf(value)) }
        val legacy = Wire.json.encodeToString(JsonElement.serializer(), value)
        DictionaryValues.checkJsonDepth(legacy, 96)
        UiPayloadBudget.check(JsonElement.serializer(), value, maxDepth = 96)
        assertThrows(IllegalArgumentException::class.java) { DictionaryValues.checkJsonDepth(legacy, 95) }
        assertThrows(IllegalArgumentException::class.java) { UiPayloadBudget.check(JsonElement.serializer(), value, maxDepth = 95) }
    }
}
