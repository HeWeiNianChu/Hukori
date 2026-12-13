package com.hewei.hukori.store

import com.hewei.hukori.model.BuiltinCapabilities
import com.hewei.hukori.model.Language
import com.hewei.hukori.model.RuleDefinition
import com.hewei.hukori.model.ScriptNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleCardSummaryTest {
    @Test fun providerActionsUseReadableCapabilityNamesInsteadOfJs() {
        val sampleDef = BuiltinCapabilities.definitions.first { !it.script?.provider.isNullOrBlank() }
        val sampleProvider = sampleDef.script!!.provider
        val rule = RuleDefinition(
            id = "readable-card",
            name = "测试卡片",
            hook = null,
            automatic = false,
            actions = listOf(
                ScriptNode(id = "a1", language = Language.JS, provider = sampleProvider),
                ScriptNode(id = "a2", language = Language.MVEL, source = "1 + 1"),
            ),
        )
        val summary = RuleCodec.card(rule).summary
        assertTrue("Expected capability name '${sampleDef.name}' in summary: $summary", summary.contains(sampleDef.name))
        assertTrue(summary.contains("MVEL"))
        assertFalse("Should not degrade provider action into 'JS · MVEL': $summary", summary.startsWith("JS"))
    }

    @Test fun pureScriptActionsRetainLanguageNamesAndEllipsizeLongLists() {
        val rule = RuleDefinition(
            id = "long-script-card",
            name = "多动作",
            hook = null,
            automatic = false,
            actions = listOf(
                ScriptNode(id = "1", language = Language.JS),
                ScriptNode(id = "2", language = Language.MVEL),
                ScriptNode(id = "3", language = Language.SHELL),
                ScriptNode(id = "4", language = Language.JS),
            ),
        )
        assertEquals("JS · MVEL · SHELL 等 4 个动作", RuleCodec.card(rule).summary)
    }
}
