package com.hewei.hukori.model

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class GlobalClipboardCapabilitiesTest {
    private fun parse(provider: String, vararg fields: Pair<String, String>, deferred: Boolean = false) =
        GlobalClipboardCapabilities.parse(ScriptNode(provider = provider,
            configuration = fields.associate { it.first to JsonPrimitive(it.second) }), deferred = deferred)

    @Test fun everyDefinitionHasAValidTemplateAndExplicitExecutionDomain() {
        GlobalClipboardCapabilities.definitions.forEach { definition ->
            val node = requireNotNull(definition.script)
            assertEquals(node.provider, GlobalClipboardCapabilities.parse(node, template = true).provider)
        }
        assertEquals(13, GlobalClipboardCapabilities.providers.size)
    }

    @Test fun readAllowsReverseIndexButItemConditionRequiresPositiveIndex() {
        assertEquals("-1", parse(GlobalClipboardCapabilities.READ, "index" to "-1").values["index"])
        assertThrows(IllegalArgumentException::class.java) { parse(GlobalClipboardCapabilities.READ, "index" to "0") }
        assertThrows(IllegalArgumentException::class.java) { parse(GlobalClipboardCapabilities.ITEM_MATCH, "index" to "-1") }
    }

    @Test fun existenceDoesNotValidateDormantRegexOrTimeFields() {
        val plan = parse(GlobalClipboardCapabilities.ITEM_MATCH, "expectation" to "EXISTS",
            "textMode" to "REGEX_FULL", "text" to "[", "time" to "RECENT", "age" to "invalid")
        assertFalse("text" in plan.values)
        assertFalse("age" in plan.values)
        assertThrows(IllegalArgumentException::class.java) {
            parse(GlobalClipboardCapabilities.ITEM_MATCH, "textMode" to "REGEX_FULL", "text" to "[")
        }
    }

    @Test fun unknownFieldsAndOversizedSearchLimitsFailBeforeExecution() {
        assertThrows(IllegalArgumentException::class.java) { parse(GlobalClipboardCapabilities.READ, "extra" to "value") }
        assertThrows(IllegalArgumentException::class.java) { parse(GlobalClipboardCapabilities.READ, "mode" to "SEARCH", "limit" to "51") }
        assertThrows(IllegalArgumentException::class.java) { parse(GlobalClipboardCapabilities.READ, "mode" to "BY_ID", "entryId" to "bad/path") }
    }
}
